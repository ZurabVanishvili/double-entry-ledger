package ledger.bench;

import static io.gatling.javaapi.core.CoreDsl.StringBody;
import static io.gatling.javaapi.core.CoreDsl.constantConcurrentUsers;
import static io.gatling.javaapi.core.CoreDsl.responseTimeInMillis;
import static io.gatling.javaapi.core.CoreDsl.scenario;
import static io.gatling.javaapi.http.HttpDsl.http;
import static io.gatling.javaapi.http.HttpDsl.status;

import io.gatling.javaapi.core.ChainBuilder;
import io.gatling.javaapi.core.ScenarioBuilder;
import io.gatling.javaapi.core.Simulation;
import io.gatling.javaapi.http.HttpProtocolBuilder;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * POST /transfers under a closed workload: {@code users} virtual users each send one transfer, then the next user
 * starts, so exactly {@code users} requests are in flight at any time. A warm-up phase (request name "warmup") runs
 * first; only the measured phase is recorded into {@code resultFile}.
 * <p>
 * Workloads ({@code -Dworkload=}):
 * <ul>
 * <li>{@code uniform}: random pairs among {@code accounts} funded customer accounts</li>
 * <li>{@code hot}: {@code accounts} funded payers all paying one merchant account with {@code shards} balance rows</li>
 * <li>{@code contention}: random pairs (both directions) among a small set of {@code accounts}</li>
 * </ul>
 */
public class TransferSimulation extends Simulation {

    private static final String BASE_URL = System.getProperty("baseUrl", "http://localhost:8084");
    private static final String WORKLOAD = System.getProperty("workload", "uniform");
    private static final int ACCOUNTS = Integer.getInteger("accounts", 1000);
    private static final int SHARDS = Integer.getInteger("shards", 1);
    private static final int USERS = Integer.getInteger("users", 64);
    private static final int WARMUP_SECONDS = Integer.getInteger("warmupSeconds", 10);
    private static final int DURATION_SECONDS = Integer.getInteger("durationSeconds", 30);
    private static final String RESULT_FILE = System.getProperty("resultFile", "target/transfer-result.json");
    private static final long SEED = Long.getLong("seed", 42L);

    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final Pattern ID = Pattern.compile("\"id\":\"([0-9a-f-]{36})\"");

    private final List<String> payers = Collections.synchronizedList(new ArrayList<>());
    private final List<String> payees = Collections.synchronizedList(new ArrayList<>());
    private final ConcurrentLinkedQueue<Integer> latencies = new ConcurrentLinkedQueue<>();
    private final Map<Integer, AtomicLong> statuses = new ConcurrentHashMap<>();
    private final AtomicLong firstStart = new AtomicLong(Long.MAX_VALUE);
    private final AtomicLong lastEnd = new AtomicLong();
    private final Map<String, Double> countersAtStart = new ConcurrentHashMap<>();

    private final HttpProtocolBuilder protocol = http.baseUrl(BASE_URL)
            .contentTypeHeader("application/json")
            .acceptHeader("application/json")
            .shareConnections();

    {
        Iterator<Map<String, Object>> feeder = Stream.generate(new java.util.function.Supplier<Map<String, Object>>() {
            private final Random random = new Random(SEED);

            @Override
            public synchronized Map<String, Object> get() {
                String from;
                String to;
                if (WORKLOAD.equals("hot")) {
                    from = payers.get(random.nextInt(payers.size()));
                    to = payees.getFirst();
                } else {
                    int a = random.nextInt(payers.size());
                    int b = (a + 1 + random.nextInt(payers.size() - 1)) % payers.size();
                    from = payers.get(a);
                    to = payers.get(b);
                }
                return Map.of("from", from, "to", to, "amount", 1 + random.nextInt(100),
                        "key", UUID.randomUUID().toString());
            }
        }).iterator();

        ChainBuilder warmup = feedAndPost("warmup", false, feeder);
        ChainBuilder measured = feedAndPost("transfer", true, feeder);
        ScenarioBuilder warm = scenario("warm-up").exec(warmup);
        ScenarioBuilder load = scenario("measured").exec(measured);
        // one extra user that snapshots the app's counters when the measured phase starts
        ScenarioBuilder counters = scenario("counters").exec(session -> {
            countersAtStart.putAll(scrapeCounters());
            return session;
        });

        setUp(warm.injectClosed(constantConcurrentUsers(USERS).during(WARMUP_SECONDS))
                .andThen(load.injectClosed(constantConcurrentUsers(USERS).during(DURATION_SECONDS)),
                        counters.injectOpen(io.gatling.javaapi.core.CoreDsl.atOnceUsers(1))))
                .protocols(protocol);
    }

    private ChainBuilder feedAndPost(String name, boolean record, Iterator<Map<String, Object>> feeder) {
        ChainBuilder chain = io.gatling.javaapi.core.CoreDsl.feed(feeder)
                .exec(session -> session.set("startedAt", System.currentTimeMillis()))
                .exec(http(name).post("/transfers")
                        .header("Idempotency-Key", "#{key}")
                        .body(StringBody("{\"fromAccountId\":\"#{from}\",\"toAccountId\":\"#{to}\","
                                + "\"amount\":#{amount},\"currency\":\"EUR\"}"))
                        .check(status().saveAs("status"), responseTimeInMillis().saveAs("rt"),
                                status().is(201)));
        if (!record) {
            return chain;
        }
        return chain.exec(session -> {
            long started = session.getLong("startedAt");
            firstStart.accumulateAndGet(started, Math::min);
            lastEnd.accumulateAndGet(System.currentTimeMillis(), Math::max);
            int status = session.contains("status") ? session.getInt("status") : 0;
            statuses.computeIfAbsent(status, s -> new AtomicLong()).incrementAndGet();
            if (status == 201 && session.contains("rt")) {
                latencies.add(session.getInt("rt"));
            }
            return session;
        });
    }

    @Override
    public void before() {
        try {
            String system = openAccount("bench-funding", "SYSTEM", 1);
            if (WORKLOAD.equals("hot")) {
                payees.add(openAccount("bench-merchant", "CUSTOMER", SHARDS));
            }
            try (ExecutorService pool = Executors.newFixedThreadPool(16)) {
                List<Future<String>> created = new ArrayList<>();
                for (int i = 0; i < ACCOUNTS; i++) {
                    created.add(pool.submit(() -> {
                        String id = openAccount("bench-customer", "CUSTOMER", 1);
                        post("/transfers", "{\"fromAccountId\":\"" + system + "\",\"toAccountId\":\"" + id
                                + "\",\"amount\":1000000000,\"currency\":\"EUR\"}", 201);
                        return id;
                    }));
                }
                for (Future<String> f : created) {
                    payers.add(f.get());
                }
            }
            payers.sort(String::compareTo); // deterministic order for the seeded feeder
            System.out.printf("[bench] setup done: workload=%s accounts=%d shards=%d users=%d%n", WORKLOAD,
                    payers.size(), SHARDS, USERS);
        } catch (Exception e) {
            throw new IllegalStateException("bench setup failed", e);
        }
    }

    /** Sums of the app's concurrency counters, scraped from /actuator/prometheus. */
    static Map<String, Double> scrapeCounters() {
        Map<String, Double> result = new TreeMap<>();
        try {
            HttpResponse<String> r = CLIENT.send(HttpRequest.newBuilder(URI.create(BASE_URL + "/actuator/prometheus"))
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
            for (String line : r.body().lines().toList()) {
                if (line.startsWith("#")) {
                    continue;
                }
                String name = line.contains("{") ? line.substring(0, line.indexOf('{')) : line.split(" ")[0];
                double value = Double.parseDouble(line.substring(line.lastIndexOf(' ') + 1));
                String key = switch (name) {
                    case "ledger_deadlocks_total" -> "deadlocks";
                    case "ledger_tx_retries_total" -> "retries";
                    case "ledger_tx_retry_exhausted_total" -> "retriesExhausted";
                    default -> null;
                };
                if (key != null) {
                    result.merge(key, value, Double::sum);
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("cannot scrape counters", e);
        }
        return result;
    }

    @Override
    public void after() {
        Map<String, Double> end = scrapeCounters();
        long deadlocks = Math.round(end.getOrDefault("deadlocks", 0.0) - countersAtStart.getOrDefault("deadlocks", 0.0));
        long retries = Math.round(end.getOrDefault("retries", 0.0) - countersAtStart.getOrDefault("retries", 0.0));
        long exhausted = Math.round(end.getOrDefault("retriesExhausted", 0.0)
                - countersAtStart.getOrDefault("retriesExhausted", 0.0));
        int[] sorted = latencies.stream().mapToInt(Integer::intValue).sorted().toArray();
        long ok = statuses.getOrDefault(201, new AtomicLong()).get();
        long total = statuses.values().stream().mapToLong(AtomicLong::get).sum();
        double seconds = Math.max(1, lastEnd.get() - firstStart.get()) / 1000.0;
        Map<String, Long> byStatus = new TreeMap<>();
        statuses.forEach((k, v) -> byStatus.put(String.valueOf(k), v.get()));
        String json = """
                {"workload":"%s","accounts":%d,"shards":%d,"users":%d,"warmupSeconds":%d,"durationSeconds":%d,
                 "measuredSeconds":%.3f,"requests":%d,"ok":%d,"failed":%d,"statusCounts":%s,
                 "tps":%.1f,"p50Ms":%d,"p95Ms":%d,"p99Ms":%d,"maxMs":%d,"meanMs":%.2f,
                 "deadlocks":%d,"retries":%d,"retriesExhausted":%d}
                """.formatted(WORKLOAD, ACCOUNTS, SHARDS, USERS, WARMUP_SECONDS, DURATION_SECONDS, seconds, total, ok,
                total - ok, toJson(byStatus), ok / seconds, percentile(sorted, 50), percentile(sorted, 95),
                percentile(sorted, 99), sorted.length == 0 ? 0 : sorted[sorted.length - 1],
                Arrays.stream(sorted).average().orElse(0), deadlocks, retries, exhausted);
        try {
            Path out = Path.of(RESULT_FILE);
            if (out.getParent() != null) {
                Files.createDirectories(out.getParent());
            }
            Files.writeString(out, json.replace("\n", "").replace("  ", " ") + "\n");
            System.out.println("[bench] " + json.replace("\n", ""));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Nearest-rank percentile. */
    static int percentile(int[] sorted, int p) {
        if (sorted.length == 0) {
            return 0;
        }
        int rank = (int) Math.ceil(p / 100.0 * sorted.length);
        return sorted[Math.max(0, rank - 1)];
    }

    private static String toJson(Map<String, Long> map) {
        StringBuilder sb = new StringBuilder("{");
        map.forEach((k, v) -> sb.append(sb.length() > 1 ? "," : "").append('"').append(k).append("\":").append(v));
        return sb.append('}').toString();
    }

    private static String openAccount(String name, String type, int shards) throws Exception {
        String body = post("/accounts", "{\"name\":\"" + name + "\",\"type\":\"" + type
                + "\",\"currency\":\"EUR\",\"balanceShards\":" + shards + "}", 201);
        Matcher m = ID.matcher(body);
        if (!m.find()) {
            throw new IllegalStateException("no id in " + body);
        }
        return m.group(1);
    }

    /** Setup requests: a 503 (retryable by contract) is retried with the same Idempotency-Key, like a real client. */
    private static String post(String path, String json, int expected) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(BASE_URL + path))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofString(json)).build();
        HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
        for (int attempt = 1; response.statusCode() == 503 && attempt < 20; attempt++) {
            Thread.sleep(50L * attempt);
            response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
        }
        if (response.statusCode() != expected) {
            throw new IllegalStateException(path + " -> " + response.statusCode() + " " + response.body());
        }
        return response.body();
    }
}
