package com.newbieking.readviewlab.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class AccountConcurrencyService {

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate rrTxTemplate;

    public AccountConcurrencyService(JdbcTemplate jdbcTemplate, PlatformTransactionManager txManager) {
        this.jdbcTemplate = jdbcTemplate;
        this.rrTxTemplate = new TransactionTemplate(txManager);
        this.rrTxTemplate.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    }

    /**
     * 反例（示例 2）：快照读 -> 内存算绝对值 -> 覆盖写，产生丢失更新（Lost Update）。
     */
    public boolean deductByStaleSnapshotOverwrite(long accountId, int delta, Runnable afterReadHook) {
        return Boolean.TRUE.equals(rrTxTemplate.execute(status -> {
            Integer balance = jdbcTemplate.queryForObject(
                    "SELECT balance FROM account WHERE id = ?", Integer.class, accountId);
            if (afterReadHook != null) {
                afterReadHook.run();
            }
            if (balance == null || balance < delta) {
                return false;
            }
            int nextBalance = balance - delta;
            jdbcTemplate.update("UPDATE account SET balance = ? WHERE id = ?", nextBalance, accountId);
            return true;
        }));
    }

    /**
     * 修复方案 1（推荐）：数据驱动的条件相对更新，将判断与算术下推至 UPDATE 当前读。
     */
    public boolean deductByConditionalRelativeUpdate(long accountId, int delta, Runnable beforeUpdateHook) {
        return Boolean.TRUE.equals(rrTxTemplate.execute(status -> {
            if (beforeUpdateHook != null) {
                beforeUpdateHook.run();
            }
            int rows = jdbcTemplate.update(
                    "UPDATE account SET balance = balance - ? WHERE id = ? AND balance >= ?",
                    delta, accountId, delta);
            return rows == 1;
        }));
    }

    /**
     * 修复方案 2：单行版本号乐观锁（CAS）。
     */
    public boolean deductByOptimisticVersion(long accountId, int delta, Runnable afterReadHook) {
        return Boolean.TRUE.equals(rrTxTemplate.execute(status -> {
            var row = jdbcTemplate.queryForMap("SELECT balance, version FROM account WHERE id = ?", accountId);
            int balance = ((Number) row.get("balance")).intValue();
            int version = ((Number) row.get("version")).intValue();
            if (afterReadHook != null) {
                afterReadHook.run();
            }
            if (balance < delta) {
                return false;
            }
            int rows = jdbcTemplate.update(
                    "UPDATE account SET balance = ?, version = version + 1 WHERE id = ? AND version = ?",
                    balance - delta, accountId, version);
            return rows == 1;
        }));
    }

    public int queryBalance(long accountId) {
        Integer balance = jdbcTemplate.queryForObject("SELECT balance FROM account WHERE id = ?", Integer.class, accountId);
        return balance == null ? 0 : balance;
    }
}
