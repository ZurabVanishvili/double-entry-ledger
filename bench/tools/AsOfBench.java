import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * Latency of GET /accounts/{id}/balance?asOf=... on the seeded journal (bench/sql/seed-journal.sql), one request at
 * a time, timed on the client with System.nanoTime. asOf instants are drawn with a fixed seed from the seeded window.
 *
 * Usage: java bench/tools/AsOfBench.java <baseUrl> <label> <days> <customers> <outFile> [warmup] [requests] [runs]
 *   label: e.g. "with-snapshots" or "without-snapshots"; output is one JSON file with all runs.
 */
public class AsOfBench {

    static final String HEAVY = "5eed0001-0000-0000-0000-000000000000";

    public static void main(String[] args) throws Exception {
        String baseUrl = args[0];
        String label = args[1];
        int days = Integer.parseInt(args[2]);
        int customers = Integer.parseInt(args[3]);
        Path out = Path.of(args[4]);
        int warmup = args.length > 5 ? Integer.parseInt(args[5]) : 50;
        int requests = args.length > 6 ? Integer.parseInt(args[6]) : 200;
        int runs = args.length > 7 ? Integer.parseInt(args[7]) : 3;

        HttpClient client = HttpClient.newHttpClient();
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        long from = today.minusDays(days).atStartOfDay(ZoneOffset.UTC).toEpochSecond();
        long to = today.atStartOfDay(ZoneOffset.UTC).toEpochSecond();

        StringBuilder json = new StringBuilder("{\"label\":\"" + label + "\",\"warmup\":" + warmup + ",\"requests\":"
                + requests + ",\"runs\":" + runs + ",\"accounts\":{");
        String[][] targets = {{"heavy", "single"}, {"typical", "many"}};
        for (int t = 0; t < targets.length; t++) {
            String kind = targets[t][0];
            Random random = new Random(42);
            json.append(t > 0 ? "," : "").append('"').append(kind).append("\":[");
            for (int run = 0; run <= runs; run++) { // run 0 is the warm-up
                int n = run == 0 ? warmup : requests;
                double[] millis = new double[n];
                for (int i = 0; i < n; i++) {
                    String account = kind.equals("heavy") ? HEAVY
                            : "5eed0003-0000-0000-0000-" + String.format("%012x", random.nextInt(customers));
                    Instant asOf = Instant.ofEpochSecond(from + (long) (random.nextDouble() * (to - from)));
                    HttpRequest request = HttpRequest.newBuilder(
                            URI.create(baseUrl + "/accounts/" + account + "/balance?asOf=" + asOf)).GET().build();
                    long start = System.nanoTime();
                    HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
                    millis[i] = (System.nanoTime() - start) / 1_000_000.0;
                    if (response.statusCode() != 200) {
                        throw new IllegalStateException(response.statusCode() + " " + response.body());
                    }
                }
                if (run == 0) {
                    continue;
                }
                double[] sorted = millis.clone();
                Arrays.sort(sorted);
                json.append(run > 1 ? "," : "").append(String.format(java.util.Locale.ROOT,
                        "{\"p50Ms\":%.2f,\"p95Ms\":%.2f,\"p99Ms\":%.2f,\"meanMs\":%.2f,\"maxMs\":%.2f}",
                        pct(sorted, 50), pct(sorted, 95), pct(sorted, 99), Arrays.stream(sorted).average().orElse(0),
                        sorted[sorted.length - 1]));
                System.out.printf("[asof] %s %s run %d: p50=%.2f ms p99=%.2f ms%n", label, kind, run, pct(sorted, 50),
                        pct(sorted, 99));
            }
            json.append(']');
        }
        json.append("}}\n");
        Files.createDirectories(out.toAbsolutePath().getParent());
        Files.writeString(out, json.toString());
    }

    /** Nearest-rank percentile. */
    static double pct(double[] sorted, int p) {
        int rank = (int) Math.ceil(p / 100.0 * sorted.length);
        return sorted[Math.max(0, rank - 1)];
    }
}
