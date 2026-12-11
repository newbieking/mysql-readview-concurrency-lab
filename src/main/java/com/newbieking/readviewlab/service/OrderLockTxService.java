package com.newbieking.readviewlab.service;

import java.util.concurrent.TimeUnit;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class OrderLockTxService {

    private final JdbcTemplate jdbcTemplate;
    private final RedissonClient redissonClient;
    private final TransactionTemplate rrTxTemplate;
    private final TransactionTemplate rcTxTemplate;

    public OrderLockTxService(JdbcTemplate jdbcTemplate,
                              RedissonClient redissonClient,
                              PlatformTransactionManager txManager) {
        this.jdbcTemplate = jdbcTemplate;
        this.redissonClient = redissonClient;
        this.rrTxTemplate = new TransactionTemplate(txManager);
        this.rrTxTemplate.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.rcTxTemplate = new TransactionTemplate(txManager);
        this.rcTxTemplate.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    /**
     * 写法一（锁闭环前提下正确）：lock 包住 tx。
     * 先拿分布式锁 -> 开新事务 -> 快照读 -> 更新 -> 提交事务 -> 释放锁。
     */
    public boolean cancelWithLockAroundTx(long orderId, Runnable afterLockHook) {
        return executeWithOrderLock(orderId, () -> Boolean.TRUE.equals(rrTxTemplate.execute(status -> {
            if (afterLockHook != null) {
                afterLockHook.run();
            }
            String current = queryStatus(orderId);
            if ("UNPAID".equals(current)) {
                jdbcTemplate.update("UPDATE orders SET status = 'CANCELLED' WHERE id = ?", orderId);
                return true;
            }
            return false;
        })));
    }

    /**
     * 正常支付入口（共用同一把分布式锁，先提交事务再释放锁）。
     */
    public boolean payWithLockAroundTx(long orderId) {
        return executeWithOrderLock(orderId, () -> Boolean.TRUE.equals(rrTxTemplate.execute(status -> {
            String current = queryStatus(orderId);
            if ("UNPAID".equals(current)) {
                jdbcTemplate.update("UPDATE orders SET status = 'PAID' WHERE id = ?", orderId);
                return true;
            }
            return false;
        })));
    }

    /**
     * 旁路写入口：绕过应用层分布式锁，直接改库（模拟定时任务/后台/手工 SQL）。
     */
    public int payBypassingLock(long orderId) {
        return Boolean.TRUE.equals(rrTxTemplate.execute(status ->
                jdbcTemplate.update("UPDATE orders SET status = 'PAID' WHERE id = ?", orderId) > 0
        )) ? 1 : 0;
    }

    /**
     * 反例（示例 1）：外层 @Transactional(RR) 在加分布式锁前查询了一张无关表 sys_config，
     * 导致整个事务的 ReadView 被钉死在 T1，即便后续严格拿到分布式锁也读到旧状态 UNPAID。
     */
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public boolean cancelBrokenByOuterTxSnapshot(long orderId, Runnable afterConfigReadHook) {
        jdbcTemplate.queryForObject("SELECT cfg_value FROM sys_config WHERE cfg_key = 'cancel_enabled'", String.class);
        if (afterConfigReadHook != null) {
            afterConfigReadHook.run();
        }
        return executeWithOrderLock(orderId, () -> {
            String current = queryStatus(orderId);
            if ("UNPAID".equals(current)) {
                jdbcTemplate.update("UPDATE orders SET status = 'CANCELLED' WHERE id = ?", orderId);
                return true;
            }
            return false;
        });
    }

    /**
     * 对比：同样外层开启事务但隔离级别改为 READ COMMITTED，每次 SELECT 都会重建 ReadView。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean cancelUnderOuterRcTx(long orderId, Runnable afterConfigReadHook) {
        jdbcTemplate.queryForObject("SELECT cfg_value FROM sys_config WHERE cfg_key = 'cancel_enabled'", String.class);
        if (afterConfigReadHook != null) {
            afterConfigReadHook.run();
        }
        return executeWithOrderLock(orderId, () -> {
            String current = queryStatus(orderId);
            if ("UNPAID".equals(current)) {
                jdbcTemplate.update("UPDATE orders SET status = 'CANCELLED' WHERE id = ?", orderId);
                return true;
            }
            return false;
        });
    }

    /**
     * 生产兜底写法：即便外层锁被旁路或快照过期，WHERE status = 'UNPAID' 下推条件更新仍可防止覆盖 PAID。
     */
    public boolean cancelWithDbConditionalUpdate(long orderId, Runnable beforeUpdateHook) {
        return executeWithOrderLock(orderId, () -> Boolean.TRUE.equals(rrTxTemplate.execute(status -> {
            String current = queryStatus(orderId);
            if (!"UNPAID".equals(current)) {
                return false;
            }
            if (beforeUpdateHook != null) {
                beforeUpdateHook.run();
            }
            int affected = jdbcTemplate.update(
                    "UPDATE orders SET status = 'CANCELLED' WHERE id = ? AND status = 'UNPAID'", orderId);
            return affected == 1;
        })));
    }

    public String queryStatus(long orderId) {
        return jdbcTemplate.queryForObject("SELECT status FROM orders WHERE id = ?", String.class, orderId);
    }

    private <T> T executeWithOrderLock(long orderId, java.util.function.Supplier<T> action) {
        RLock lock = redissonClient.getLock("lab:order:lock:" + orderId);
        boolean acquired = false;
        try {
            acquired = lock.tryLock(10, 30, TimeUnit.SECONDS);
            if (!acquired) {
                throw new IllegalStateException("Failed to acquire lock for order " + orderId);
            }
            return action.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } finally {
            if (acquired && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }
}
