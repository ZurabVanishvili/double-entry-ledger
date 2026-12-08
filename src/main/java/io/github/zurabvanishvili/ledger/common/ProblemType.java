package io.github.zurabvanishvili.ledger.common;

import java.net.URI;
import org.springframework.http.HttpStatus;

/**
 * Every error the API can return. The {@code type} URI is stable and documented in docs/problems.md; clients
 * should branch on it, never on {@code title} or {@code detail}.
 */
public enum ProblemType {
    VALIDATION_FAILED("validation-failed", HttpStatus.BAD_REQUEST, "Request validation failed"),
    MALFORMED_REQUEST("malformed-request", HttpStatus.BAD_REQUEST, "Malformed request"),
    IDEMPOTENCY_KEY_MISSING("idempotency-key-missing", HttpStatus.BAD_REQUEST, "Idempotency-Key header is required"),
    IDEMPOTENCY_KEY_REUSED("idempotency-key-reused", HttpStatus.CONFLICT,
            "Idempotency-Key was already used with a different request"),
    ACCOUNT_NOT_FOUND("account-not-found", HttpStatus.NOT_FOUND, "Account not found"),
    TRANSFER_NOT_FOUND("transfer-not-found", HttpStatus.NOT_FOUND, "Transfer not found"),
    HOLD_NOT_FOUND("hold-not-found", HttpStatus.NOT_FOUND, "Hold not found"),
    CURRENCY_MISMATCH("currency-mismatch", HttpStatus.UNPROCESSABLE_ENTITY,
            "Cross-currency movements are not supported"),
    SAME_ACCOUNT("same-account", HttpStatus.UNPROCESSABLE_ENTITY, "Source and destination account are the same"),
    INSUFFICIENT_FUNDS("insufficient-funds", HttpStatus.UNPROCESSABLE_ENTITY, "Insufficient available balance"),
    HOT_ACCOUNT_HOLD_NOT_SUPPORTED("hot-account-hold-not-supported", HttpStatus.UNPROCESSABLE_ENTITY,
            "Holds cannot reserve funds on a sharded (hot) account"),
    CAPTURE_EXCEEDS_HOLD("capture-exceeds-hold", HttpStatus.UNPROCESSABLE_ENTITY,
            "Capture amount exceeds the held amount"),
    HOLD_NOT_ACTIVE("hold-not-active", HttpStatus.CONFLICT, "Hold is no longer active"),
    HOLD_EXPIRED("hold-expired", HttpStatus.CONFLICT, "Hold has expired"),
    RECONCILIATION_NOT_RUN("reconciliation-not-run", HttpStatus.NOT_FOUND, "No reconciliation run exists yet"),
    ALREADY_REVERSED("already-reversed", HttpStatus.CONFLICT, "Transfer was already reversed"),
    CONCURRENCY_CONFLICT("concurrency-conflict", HttpStatus.SERVICE_UNAVAILABLE,
            "Transaction aborted by concurrent updates; retry later"),
    STORAGE_UNAVAILABLE("storage-unavailable", HttpStatus.SERVICE_UNAVAILABLE, "Ledger storage is unavailable"),
    INTERNAL_ERROR("internal-error", HttpStatus.INTERNAL_SERVER_ERROR, "Internal error");

    public static final String BASE_URI =
            "https://github.com/ZurabVanishvili/double-entry-ledger/blob/main/docs/problems.md#";

    private final String slug;
    private final HttpStatus status;
    private final String title;

    ProblemType(String slug, HttpStatus status, String title) {
        this.slug = slug;
        this.status = status;
        this.title = title;
    }

    public URI uri() {
        return URI.create(BASE_URI + slug);
    }

    public String slug() {
        return slug;
    }

    public HttpStatus status() {
        return status;
    }

    public String title() {
        return title;
    }
}
