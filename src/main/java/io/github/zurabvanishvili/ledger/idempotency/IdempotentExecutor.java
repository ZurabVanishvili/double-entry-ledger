package io.github.zurabvanishvili.ledger.idempotency;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.zurabvanishvili.ledger.common.ApiException;
import io.github.zurabvanishvili.ledger.common.ProblemType;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Executes a request at most once per (scope, Idempotency-Key). Must run inside the same database transaction as
 * the work it protects: the key, the money movement and the stored response commit or roll back together.
 * <p>
 * Only successful outcomes are recorded. A request that fails (insufficient funds, validation, crash) rolls back
 * its key with everything else, so a retry with the same key executes again; it cannot double-apply because the
 * failed attempt applied nothing.
 */
@Service
public class IdempotentExecutor {

    private static final Pattern VALID_KEY = Pattern.compile("[A-Za-z0-9._:-]{1,100}");

    private final IdempotencyRepository repository;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;

    IdempotentExecutor(IdempotencyRepository repository, ObjectMapper objectMapper, MeterRegistry meterRegistry) {
        this.repository = repository;
        this.objectMapper = objectMapper;
        this.meterRegistry = meterRegistry;
    }

    public static void requireValidKey(String key) {
        if (key == null || key.isBlank()) {
            throw new ApiException(ProblemType.IDEMPOTENCY_KEY_MISSING, "Send an Idempotency-Key header (for example a UUID)");
        }
        if (!VALID_KEY.matcher(key).matches()) {
            throw new ApiException(ProblemType.VALIDATION_FAILED,
                    "Idempotency-Key must be 1-100 characters of [A-Za-z0-9._:-]");
        }
    }

    /**
     * @param request the parsed request; its canonical SHA-256 is compared on replay
     * @param work    produces the response body; runs only if the key is new
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Result execute(String scope, String key, Object request, int successStatus, Supplier<?> work) {
        requireValidKey(key);
        String hash = RequestHasher.hash(scope, request);
        if (!repository.claim(scope, key, hash)) {
            IdempotencyRepository.Existing existing = repository.find(scope, key).orElseThrow();
            if (!existing.requestHash().equals(hash)) {
                throw new ApiException(ProblemType.IDEMPOTENCY_KEY_REUSED,
                        "Idempotency-Key '" + key + "' was used for a different request", Map.of("idempotencyKey", key));
            }
            meterRegistry.counter("ledger.idempotency.replays", "scope", scope).increment();
            return new Result(new StoredResponse(existing.status(), existing.body()), true);
        }
        String body = toJson(work.get());
        repository.complete(scope, key, successStatus, body);
        return new Result(new StoredResponse(successStatus, body), false);
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("cannot serialise response", e);
        }
    }

    public record Result(StoredResponse response, boolean replayed) {
    }
}
