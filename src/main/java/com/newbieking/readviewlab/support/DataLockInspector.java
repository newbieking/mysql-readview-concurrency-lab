package com.newbieking.readviewlab.support;

import java.util.List;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class DataLockInspector {

    private final JdbcTemplate jdbcTemplate;

    public DataLockInspector(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public record LockRecord(
            String tableName,
            String indexName,
            String lockType,
            String lockMode,
            String lockStatus,
            String lockData) {}

    public List<LockRecord> snapshotRecordLocks() {
        String sql = """
                SELECT OBJECT_NAME, INDEX_NAME, LOCK_TYPE, LOCK_MODE, LOCK_STATUS, LOCK_DATA
                FROM performance_schema.data_locks
                WHERE OBJECT_SCHEMA = DATABASE()
                  AND LOCK_TYPE = 'RECORD'
                ORDER BY OBJECT_NAME, INDEX_NAME, LOCK_DATA
                """;
        return jdbcTemplate.query(sql, (rs, rowNum) -> new LockRecord(
                rs.getString("OBJECT_NAME"),
                rs.getString("INDEX_NAME"),
                rs.getString("LOCK_TYPE"),
                rs.getString("LOCK_MODE"),
                rs.getString("LOCK_STATUS"),
                rs.getString("LOCK_DATA")
        ));
    }

    public String formatLocks(List<LockRecord> locks) {
        if (locks.isEmpty()) {
            return "(no RECORD locks)";
        }
        return locks.stream()
                .map(l -> String.format("%s[%s] %s (%s) data=%s",
                        l.tableName(), l.indexName(), l.lockMode(), l.lockStatus(), l.lockData()))
                .collect(Collectors.joining("\n"));
    }
}
