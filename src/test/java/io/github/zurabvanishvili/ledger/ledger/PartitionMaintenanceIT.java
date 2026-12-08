package io.github.zurabvanishvili.ledger.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.zurabvanishvili.ledger.support.IntegrationTest;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class PartitionMaintenanceIT extends IntegrationTest {

    @Autowired
    PartitionMaintenance maintenance;

    @Test
    void future_monthly_partitions_exist_after_startup_and_creation_is_idempotent() {
        maintenance.ensurePartitions();
        maintenance.ensurePartitions();

        LocalDate month = LocalDate.now(ZoneOffset.UTC).withDayOfMonth(1);
        for (int i = 0; i <= 3; i++) {
            String name = "postings_" + month.plusMonths(i).format(DateTimeFormatter.ofPattern("yyyy_MM"));
            assertThat(jdbc.sql("select to_regclass(?) is not null").param(name).query(Boolean.class).single())
                    .as(name).isTrue();
        }
    }

    @Test
    void posting_outside_every_partition_is_rejected_rather_than_stored_in_a_default_partition() {
        assertThatThrownBy(() -> jdbc.sql("""
                        insert into postings (transaction_id, account_id, currency, amount, posted_at)
                        values (gen_random_uuid(), gen_random_uuid(), 'EUR', 1, '1999-01-01T00:00:00Z')""").update())
                .hasMessageContaining("no partition of relation \"postings\" found for row");
    }
}
