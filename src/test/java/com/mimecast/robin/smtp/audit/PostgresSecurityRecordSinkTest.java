package com.mimecast.robin.smtp.audit;

import org.junit.jupiter.api.Test;

import java.time.YearMonth;

import static org.junit.jupiter.api.Assertions.assertTrue;

class PostgresSecurityRecordSinkTest {
    @Test
    void createsMissingPartitionedTableAndMonthlyPartitions() {
        String table = PostgresSecurityRecordSink.createTableSql("security_record");
        String partition = PostgresSecurityRecordSink.createPartitionSql("security_record", YearMonth.of(2026, 12));

        assertTrue(table.startsWith("CREATE TABLE IF NOT EXISTS security_record"));
        assertTrue(table.contains("PARTITION BY RANGE (recorded_at)"));
        assertTrue(table.contains("record_version INTEGER NOT NULL"));
        assertTrue(partition.contains("CREATE TABLE IF NOT EXISTS security_record_p_202612"));
        assertTrue(partition.contains("FROM ('2026-12-01T00:00:00Z')"));
        assertTrue(partition.contains("TO ('2027-01-01T00:00:00Z')"));
    }
}
