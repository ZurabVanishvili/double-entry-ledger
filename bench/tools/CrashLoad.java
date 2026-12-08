import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Load driver for the crash test (bench/crash-test.sh). Every request carries a unique Idempotency-Key and is
 * remembered with its outcome, so after the crash every request whose outcome the client never learned can be
 * resolved by retrying it with the same key.
 *
 *   setup   <baseUrl> <accounts> <dir>            opens and funds accounts, writes dir/accounts.txt
 *   load    <baseUrl> <seconds> <threads> <dir>   random transfers, writes dir/attempts.tsv and dir/load.json
 *   resolve <baseUrl> <dir>                       retries every unacknowledged attempt with its key,
 *                                                 checks every acknowledged transfer exists, writes dir/resolve.json
 */
public class CrashLoad {

    static final Pattern ID = Pattern.compile("\"id\":\"([0-9a-f-]{36})\"");
    static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    record Attempt(String key, String from, String to, long amount, String outcome, String transferId) {
        String body() {
            return "{\"fromAccountId\":\"" + from + "\",\"toAccountId\":\"" + to + "\",\"amount\":" + amount
                    + ",\"currency\":\"EUR\"}";
        }
    }

    public static void main(String[] args) throws Exception {
        switch (args[0]) {
            case "setup" -> setup(args[1], Integer.parseInt(args[2]), Path.of(args[3]));
            case "load" -> load(args[1], Integer.parseInt(args[2]), Integer.parseInt(args[3]), Path.of(args[4]));
            case "resolve" -> resolve(args[1], Path.of(args[2]));
            default -> throw new IllegalArgumentException(args[0]);
        }
    }

    static void setup(String base, int n, Path dir) throws Exception {
        String system = id(post(base, "/accounts", "{\"name\":\"crash-funding\",\"type\":\"SYSTEM\",\"currency\":\"EUR\"}",
                UUID.randomUUID().toString()));
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            String id = id(post(base, "/accounts", "{\"name\":\"crash-" + i + "\",\"type\":\"CUSTOMER\",\"currency\":\"EUR\"}",
                    UUID.randomUUID().toString()));
            post(base, "/transfers", "{\"fromAccountId\":\"" + system + "\",\"toAccountId\":\"" + id
                    + "\",\"amount\":100000,\"currency\":\"EUR\"}", UUID.randomUUID().toString());
            ids.add(id);
        }
        Files.createDirectories(dir);
        Files.write(dir.resolve("accounts.txt"), ids);
        System.out.println("[crash] opened and funded " + n + " accounts");
    }

    static void load(String base, int seconds, int threads, Path dir) throws Exception {
        List<String> accounts = Files.readAllLines(dir.resolve("accounts.txt"));
        List<Attempt> attempts = Collections.synchronizedList(new ArrayList<>());
        long deadline = System.nanoTime() + seconds * 1_000_000_000L;
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int t = 0; t < threads; t++) {
                int seed = t;
                pool.submit(() -> {
                    Random random = new Random(seed);
                    while (System.nanoTime() < deadline) {
                        String from = accounts.get(random.nextInt(accounts.size()));
                        String to = accounts.get(random.nextInt(accounts.size()));
                        if (from.equals(to)) {
                            continue;
                        }
                        Attempt a = new Attempt(UUID.randomUUID().toString(), from, to, 1 + random.nextInt(500), null, null);
                        String outcome;
                        String transferId = null;
                        try {
                            HttpResponse<String> r = send(base, "/transfers", a.body(), a.key());
                            outcome = String.valueOf(r.statusCode());
                            if (r.statusCode() == 201) {
                                transferId = id(r.body());
                            }
                        } catch (java.net.ConnectException e) {
                            outcome = "refused"; // nothing listening (app down): never reached the server
                            sleep(50);
                        } catch (IOException e) {
                            outcome = "no-response"; // in flight when the process died: outcome unknown
                            sleep(50);
                        }
                        attempts.add(new Attempt(a.key(), from, to, a.amount(), outcome, transferId));
                    }
                    return null;
                });
            }
        }
        List<String> lines = attempts.stream()
                .map(a -> String.join("\t", a.key(), a.from(), a.to(), String.valueOf(a.amount()), a.outcome(),
                        a.transferId() == null ? "-" : a.transferId()))
                .toList();
        Files.write(dir.resolve("attempts.tsv"), lines);
        Map<String, Long> byOutcome = count(attempts.stream().map(Attempt::outcome).toList());
        String json = "{\"attempts\":" + attempts.size() + ",\"outcomes\":" + toJson(byOutcome) + "}";
        Files.writeString(dir.resolve("load.json"), json);
        System.out.println("[crash] load " + json);
    }

    static void resolve(String base, Path dir) throws Exception {
        List<Attempt> attempts = Files.readAllLines(dir.resolve("attempts.tsv")).stream().map(l -> l.split("\t"))
                .map(p -> new Attempt(p[0], p[1], p[2], Long.parseLong(p[3]), p[4], p[5].equals("-") ? null : p[5]))
                .toList();
        AtomicLong ackedMissing = new AtomicLong();
        Map<String, AtomicLong> resolved = new ConcurrentHashMap<>();
        long committedKeys = 0;
        try (ExecutorService pool = Executors.newFixedThreadPool(16)) {
            List<java.util.concurrent.Future<String>> futures = new ArrayList<>();
            for (Attempt a : attempts) {
                futures.add(pool.submit(() -> {
                    if (a.outcome().equals("201")) {
                        // acknowledged before the crash: must still exist afterwards
                        int status = CLIENT.send(HttpRequest.newBuilder(URI.create(base + "/transfers/" + a.transferId()))
                                .GET().build(), HttpResponse.BodyHandlers.ofString()).statusCode();
                        if (status != 200) {
                            ackedMissing.incrementAndGet();
                        }
                        return "201";
                    }
                    if (a.outcome().startsWith("4")) {
                        return a.outcome(); // definitive rejection (e.g. insufficient funds): nothing to resolve
                    }
                    // unknown outcome (no response, 5xx): retry with the same key until the answer is definitive
                    for (int i = 0; i < 20; i++) {
                        try {
                            HttpResponse<String> r = send(base, "/transfers", a.body(), a.key());
                            if (r.statusCode() < 500) {
                                String how = r.statusCode() == 201
                                        ? (r.headers().firstValue("Idempotent-Replayed").orElse("false").equals("true")
                                                ? "replayed" : "created")
                                        : String.valueOf(r.statusCode());
                                resolved.computeIfAbsent(how, k -> new AtomicLong()).incrementAndGet();
                                return r.statusCode() == 201 ? "201" : how;
                            }
                        } catch (IOException e) {
                            // still recovering
                        }
                        sleep(500);
                    }
                    resolved.computeIfAbsent("unresolved", k -> new AtomicLong()).incrementAndGet();
                    return "unresolved";
                }));
            }
            for (var f : futures) {
                if (f.get().equals("201")) {
                    committedKeys++;
                }
            }
        }
        Map<String, Long> res = new TreeMap<>();
        resolved.forEach((k, v) -> res.put(k, v.get()));
        String json = "{\"attempts\":" + attempts.size() + ",\"acknowledgedBeforeCrash\":"
                + attempts.stream().filter(a -> a.outcome().equals("201")).count()
                + ",\"acknowledgedButMissing\":" + ackedMissing.get() + ",\"resolvedByRetry\":" + toJson(res)
                + ",\"keysEndingInATransfer\":" + committedKeys + "}";
        Files.writeString(dir.resolve("resolve.json"), json);
        System.out.println("[crash] resolve " + json);
    }

    static HttpResponse<String> send(String base, String path, String body, String key) throws IOException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json").header("Idempotency-Key", key)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        try {
            return CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }

    static String post(String base, String path, String body, String key) throws IOException {
        HttpResponse<String> r = send(base, path, body, key);
        if (r.statusCode() != 201) {
            throw new IllegalStateException(path + " -> " + r.statusCode() + " " + r.body());
        }
        return r.body();
    }

    static String id(String body) {
        Matcher m = ID.matcher(body);
        if (!m.find()) {
            throw new IllegalStateException("no id in " + body);
        }
        return m.group(1);
    }

    static Map<String, Long> count(List<String> values) {
        Map<String, Long> result = new TreeMap<>();
        values.forEach(v -> result.merge(v, 1L, Long::sum));
        return result;
    }

    static String toJson(Map<String, Long> map) {
        StringBuilder sb = new StringBuilder("{");
        map.forEach((k, v) -> sb.append(sb.length() > 1 ? "," : "").append('"').append(k).append("\":").append(v));
        return sb.append('}').toString();
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
