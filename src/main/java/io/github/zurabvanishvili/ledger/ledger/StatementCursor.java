package io.github.zurabvanishvili.ledger.ledger;

import io.github.zurabvanishvili.ledger.common.ApiException;
import io.github.zurabvanishvili.ledger.common.ProblemType;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Base64;

/**
 * Opaque keyset cursor: the (posted_at, id) of the last line of the previous page. Unlike OFFSET, the cost of a page
 * does not grow with its depth, and lines inserted meanwhile do not shift or duplicate entries across pages.
 */
record StatementCursor(Instant postedAt, long postingId) {

    String encode() {
        String raw = postedAt + "|" + postingId;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    static StatementCursor decode(String token) {
        try {
            String raw = new String(Base64.getUrlDecoder().decode(token), StandardCharsets.UTF_8);
            int bar = raw.indexOf('|');
            return new StatementCursor(Instant.parse(raw.substring(0, bar)), Long.parseLong(raw.substring(bar + 1)));
        } catch (IllegalArgumentException | DateTimeParseException | IndexOutOfBoundsException e) {
            throw new ApiException(ProblemType.MALFORMED_REQUEST, "cursor is not a valid statement cursor");
        }
    }
}
