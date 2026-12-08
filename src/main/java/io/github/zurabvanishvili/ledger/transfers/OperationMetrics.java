package io.github.zurabvanishvili.ledger.transfers;

import io.github.zurabvanishvili.ledger.common.ApiException;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

/** {@code ledger.operation.duration{operation, outcome}}: latency of every money movement, retries included. */
@Component
class OperationMetrics {

    private final MeterRegistry registry;

    OperationMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    <T> T timed(String operation, Supplier<T> work) {
        Timer.Sample sample = Timer.start(registry);
        String outcome = "error";
        try {
            T result = work.get();
            outcome = "ok";
            return result;
        } catch (ApiException e) {
            outcome = e.type().slug();
            throw e;
        } finally {
            sample.stop(Timer.builder("ledger.operation.duration")
                    .description("Latency of ledger operations including transient-failure retries")
                    .tag("operation", operation).tag("outcome", outcome)
                    .publishPercentileHistogram()
                    .register(registry));
        }
    }
}
