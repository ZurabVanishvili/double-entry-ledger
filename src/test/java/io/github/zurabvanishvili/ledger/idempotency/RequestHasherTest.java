package io.github.zurabvanishvili.ledger.idempotency;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RequestHasherTest {

    record Request(String b, long a) {
    }

    @Test
    void hash_is_sha256_hex_and_stable() {
        String hash = RequestHasher.hash("scope", new Request("x", 1));
        assertThat(hash).hasSize(64).matches("[0-9a-f]{64}");
        assertThat(RequestHasher.hash("scope", new Request("x", 1))).isEqualTo(hash);
    }

    @Test
    void map_key_order_does_not_change_the_hash() {
        Map<String, Object> ab = new LinkedHashMap<>();
        ab.put("a", 1);
        ab.put("b", "x");
        Map<String, Object> ba = new LinkedHashMap<>();
        ba.put("b", "x");
        ba.put("a", 1);
        assertThat(RequestHasher.hash("s", ab)).isEqualTo(RequestHasher.hash("s", ba));
    }

    @Test
    void any_field_change_or_another_scope_changes_the_hash() {
        String base = RequestHasher.hash("s", new Request("x", 1));
        assertThat(RequestHasher.hash("s", new Request("x", 2))).isNotEqualTo(base);
        assertThat(RequestHasher.hash("s", new Request("y", 1))).isNotEqualTo(base);
        assertThat(RequestHasher.hash("other", new Request("x", 1))).isNotEqualTo(base);
    }
}
