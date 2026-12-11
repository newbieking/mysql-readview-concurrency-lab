package com.newbieking.readviewlab;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

class Case03_PhantomExposureTest extends BaseLabTest {

    @Autowired
    private PlatformTransactionManager txManager;

    private TransactionTemplate rrTx() {
        TransactionTemplate tt = new TransactionTemplate(txManager);
        tt.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        return tt;
    }

    @Test
    @DisplayName("示例 3（复现 Bug）：T1 快照读 0 行 -> T3 当前读 UPDATE 命中新插入行并改写 DB_TRX_ID -> T4 快照读突然冒出幻行")
    void currentReadUpdateMaterializesPhantomRowIntoSnapshot() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch t1SnapshotDone = new CountDownLatch(1);
        CountDownLatch t2InsertCommitted = new CountDownLatch(1);
        try {
            Future<int[]> txA = pool.submit(() -> rrTx().execute(status -> {
                // T1: 首次快照读，确认 user_id = 2 没有记录（创建 ReadView）
                List<Long> before = jdbcTemplate.queryForList(
                        "SELECT id FROM orders WHERE user_id = 2", Long.class);
                t1SnapshotDone.countDown();
                await(t2InsertCommitted);

                // T3: 当前读批量更新（无视 ReadView），命中事务 B 新提交的 id = 201
                int updated = jdbcTemplate.update(
                        "UPDATE orders SET status = 'CLOSED' WHERE user_id = 2");

                // T4: 再次快照读 -> 因为 DB_TRX_ID 已被改写为事务 A 自身，幻行 id = 201 暴露
                List<Long> after = jdbcTemplate.queryForList(
                        "SELECT id FROM orders WHERE user_id = 2", Long.class);
                return new int[]{before.size(), updated, after.size()};
            }));

            Future<Void> txB = pool.submit(() -> {
                await(t1SnapshotDone);
                rrTx().executeWithoutResult(status -> jdbcTemplate.update(
                        "INSERT INTO orders (id, user_id, status, amount, version) VALUES (201, 2, 'INIT', 50, 0)"));
                t2InsertCommitted.countDown();
                return null;
            });

            txB.get();
            int[] result = txA.get();
            assertThat(result).containsExactly(0, 1, 1);
            assertThat(jdbcTemplate.queryForObject("SELECT status FROM orders WHERE id = 201", String.class))
                    .isEqualTo("CLOSED");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("修复方案：判空插入场景，单行 CAS 无行可比对，必须依靠数据库 UNIQUE KEY 兜底防重")
    void uniqueIndexPreventsDuplicateInsertOnCheckThenInsert() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch bothCheckedEmpty = new CountDownLatch(2);
        try {
            java.util.concurrent.Callable<Boolean> checkThenInsert = () -> {
                try {
                    return Boolean.TRUE.equals(rrTx().execute(status -> {
                        Integer cnt = jdbcTemplate.queryForObject(
                                "SELECT COUNT(*) FROM unique_orders WHERE user_id = 9 AND biz_no = 'BIZ-001'",
                                Integer.class);
                        bothCheckedEmpty.countDown();
                        await(bothCheckedEmpty);
                        if (cnt != null && cnt > 0) {
                            return false;
                        }
                        jdbcTemplate.update(
                                "INSERT INTO unique_orders (user_id, biz_no, status) VALUES (9, 'BIZ-001', 'INIT')");
                        return true;
                    }));
                } catch (DuplicateKeyException e) {
                    return false;
                }
            };

            Future<Boolean> f1 = pool.submit(checkThenInsert);
            Future<Boolean> f2 = pool.submit(checkThenInsert);

            boolean r1 = f1.get();
            boolean r2 = f2.get();
            // 并发判空都返回 0，但唯一索引 uk_user_biz 严格保证只有 1 个事务插入成功
            assertThat(r1 ^ r2).isTrue();
            Integer finalCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM unique_orders WHERE user_id = 9 AND biz_no = 'BIZ-001'",
                    Integer.class);
            assertThat(finalCount).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }
}
